package com.sithux24.handcontrol

import android.content.Context
import kotlin.math.hypot

/** One tracked hand. nx/ny are 0..1 in the upright, mirrored camera frame. aspect = width / height. */
class Hand(val nx: FloatArray, val ny: FloatArray, val aspect: Float)

enum class Pose {
    NONE, POINT, PINCH, PALM, FOUR, TWO, THREE, ROCK, SHAKA, PINKY, MENU3,
    FIST, THUMB_UP, THUMB_DOWN, OTHER
}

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
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long)
    fun touchBegin(x: Float, y: Float, holdMs: Long)
    fun touchMove(x: Float, y: Float)
    fun touchEnd(x: Float, y: Float)
    fun menuVisible(): Boolean
    fun toggleMenu()
    fun menuTap(x: Float, y: Float)
    fun perform(action: MenuAction)
    fun isRinging(): Boolean
    fun answerCall()
    fun declineCall()
    fun isPaused(): Boolean
    fun setPaused(paused: Boolean)
}

/**
 * Turns hand landmarks into phone actions (normal mode, hand 30-60 cm from the camera).
 *
 *  Index finger only           cursor
 *  Pinch, release              tap (cursor freezes while you close your fingers, so taps land where you aimed)
 *  Pinch, move                 live drag / scroll
 *  Pinch, hold still, move     grab and move an icon (touch-and-hold, then drag)
 *  Open palm, move             scroll / swipe (the page follows your palm)
 *  Thumb up / down             volume up / down
 *  Hold 1 s: fist = back, two fingers = home, index+little = recent apps,
 *            thumb+little = notifications, little finger = play/pause,
 *            four fingers (thumb across palm) = screenshot, index+middle+little = quick menu
 *  Hold 1.5 s: three fingers = pause / resume
 */
class GestureEngine(context: Context, private val sinkProvider: () -> ControlSink?) {

    private val ctx = context.applicationContext
    private val fx = OneEuroFilter(1.0, 0.012)
    private val fy = OneEuroFilter(1.0, 0.012)
    private val pfx = OneEuroFilter(1.0, 0.01)
    private val pfy = OneEuroFilter(1.0, 0.01)

    private var curX = 0f
    private var curY = 0f
    private var hasPos = false

    private var pose = Pose.NONE
    private var cand = Pose.NONE
    private var candSince = 0L
    private var pinchRaw = false
    private var closing = false
    private var lastSeen = 0L

    // pinch
    private var pinchStart = 0L
    private var anchorX = 0f
    private var anchorY = 0f
    private var touching = false
    private var grabbed = false
    private var touchX = 0f
    private var touchY = 0f

    // palm scroll
    private var palmRefX = 0f
    private var palmRefY = 0f
    private var palmX = 0f
    private var palmY = 0f

    // hold gestures
    private var holdPose = Pose.NONE
    private var holdStart = 0L
    private var holdFired = false
    private var cooldownUntil = 0L

    // thumbs
    private var thumbStart = 0L
    private var nextVolume = 0L
    private var thumbFired = false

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

        // Map index fingertip to the screen using a central part of the camera view.
        val region = 0.72f - 0.42f * cfg.speed / 100f
        val tx = (((hand.nx[8] - 0.5f) / region + 0.5f).coerceIn(0f, 1f)) * w
        val ty = (((hand.ny[8] - 0.45f) / (region * 0.9f) + 0.5f).coerceIn(0f, 1f)) * h
        val minCut = 3.2 - 2.8 * cfg.smoothing / 100.0
        fx.setParams(minCut, 0.012)
        fy.setParams(minCut, 0.012)
        pfx.setParams(minCut, 0.01)
        pfy.setParams(minCut, 0.01)
        val tSec = now / 1000.0
        val sx = fx.filter(tx.toDouble(), tSec).toFloat()
        val sy = fy.filter(ty.toDouble(), tSec).toFloat()
        // Palm position (relative, in screen pixels) for palm scrolling.
        palmX = pfx.filter((((hand.nx[9] - 0.5f) / region) * w * 1.25f).toDouble(), tSec).toFloat()
        palmY = pfy.filter((((hand.ny[9] - 0.5f) / (region * 0.9f)) * h * 1.25f).toDouble(), tSec).toFloat()

        if (!hasPos) {
            curX = sx
            curY = sy
            hasPos = true
        }

        // Pose with a short stability window. Pinch reacts fast, palm slowly.
        val raw = classify(px, py, hs)
        if (raw != cand) {
            cand = raw
            candSince = now
        }
        val need = when {
            raw == Pose.PINCH -> 40L
            pose == Pose.PINCH -> 50L
            raw == Pose.PALM -> 150L
            else -> 90L
        }
        if (cand != pose && now - candSince >= need) {
            val old = pose
            pose = cand
            onPoseChange(s, old, now, cfg, w, h)
        }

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
                if (!closing) {
                    curX = sx
                    curY = sy
                }
                s.cursor(CursorState(curX, curY, CursorMode.POINT, 0f, "Move"))
            }
            Pose.PINCH -> pinchUpdate(s, now, sx, sy, w, cfg)
            Pose.PALM -> palmUpdate(s, w, h, cfg)
            Pose.THUMB_UP, Pose.THUMB_DOWN -> thumbUpdate(s, now)
            else -> {
                s.cursor(CursorState(curX, curY, CursorMode.IDLE, hold.first, hold.second ?: restLabel()))
            }
        }
    }

    fun reset() {
        val s = sinkProvider()
        if (touching && s != null) s.touchEnd(touchX, touchY)
        touching = false
        pose = Pose.NONE
        cand = Pose.NONE
        holdPose = Pose.NONE
        lastSeen = 0L
        hasPos = false
        fx.reset()
        fy.reset()
        pfx.reset()
        pfy.reset()
    }

    private fun restLabel(): String? = null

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
        val indexNotCurled = dist(px, py, 8, 0) > 1.1f * hs
        val pinch = (if (pinchRaw) pr < 0.55f else pr < 0.36f) && indexNotCurled
        pinchRaw = pinch
        // Fingers are closing in: freeze the cursor so the tap lands where you aimed.
        closing = indexNotCurled && pr < 0.75f
        if (pinch) return Pose.PINCH

        if (idx && mid && ring && pnk) return if (thumbOut) Pose.PALM else Pose.FOUR
        if (idx && !mid && !ring && !pnk) return Pose.POINT
        if (idx && mid && !ring && !pnk) return Pose.TWO
        if (idx && mid && ring && !pnk) return Pose.THREE
        if (idx && !mid && !ring && pnk) return Pose.ROCK
        if (idx && mid && !ring && pnk) return Pose.MENU3
        if (!idx && !mid && !ring && pnk) return if (thumbOut) Pose.SHAKA else Pose.PINKY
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

    private fun onPoseChange(s: ControlSink, old: Pose, now: Long, cfg: Cfg, w: Float, h: Float) {
        if (old == Pose.PINCH) pinchEnd(s, now)
        if (old == Pose.PALM) palmEnd(s)
        if (pose == Pose.PINCH) pinchBegin(now)
        if (pose == Pose.PALM && !s.menuVisible() && !s.isPaused()) palmBegin(s, w, h)
        if (pose == Pose.THUMB_UP || pose == Pose.THUMB_DOWN) {
            thumbStart = now
            nextVolume = now + 250L
            thumbFired = false
        }
    }

    // ---------------------------------------------------------------- pinch

    private fun pinchBegin(now: Long) {
        pinchStart = now
        touching = false
        grabbed = false
        // The cursor was frozen while the fingers closed, so this is where you aimed.
        anchorX = curX
        anchorY = curY
    }

    private fun pinchUpdate(s: ControlSink, now: Long, sx: Float, sy: Float, w: Float, cfg: Cfg) {
        // Cursor stays put until you start moving on purpose.
        val menu = s.menuVisible()
        if (!menu) {
            if (!touching) {
                val d = hypot(sx - anchorX, sy - anchorY)
                if (d > 0.04f * w) {
                    touching = true
                    touchX = anchorX
                    touchY = anchorY
                    s.touchBegin(anchorX, anchorY, 1L)
                } else if (now - pinchStart > GRAB_MS) {
                    touching = true
                    grabbed = true
                    touchX = anchorX
                    touchY = anchorY
                    s.touchBegin(anchorX, anchorY, 450L)
                }
            }
            if (touching) {
                curX = sx
                curY = sy
                touchX = curX
                touchY = curY
                s.touchMove(touchX, touchY)
            }
        }
        if (touching) {
            s.cursor(CursorState(curX, curY, CursorMode.DRAG, 0f, if (grabbed) "Move" else "Drag", anchorX, anchorY))
        } else {
            val prog = if (menu) 0f else ((now - pinchStart).toFloat() / GRAB_MS).coerceIn(0f, 1f)
            s.cursor(CursorState(anchorX, anchorY, CursorMode.PINCH, prog, "Tap"))
        }
    }

    private fun pinchEnd(s: ControlSink, now: Long) {
        if (s.menuVisible()) {
            if (!touching) s.menuTap(anchorX, anchorY)
            touching = false
            return
        }
        if (touching) {
            s.touchEnd(touchX, touchY)
            touching = false
        } else if (now - pinchStart >= 40L) {
            s.tap(anchorX, anchorY)
        }
    }

    // ---------------------------------------------------------------- palm scroll

    private fun palmBegin(s: ControlSink, w: Float, h: Float) {
        palmRefX = palmX
        palmRefY = palmY
        touching = true
        touchX = w / 2f
        touchY = h * 0.5f
        s.touchBegin(touchX, touchY, 1L)
    }

    private fun palmUpdate(s: ControlSink, w: Float, h: Float, cfg: Cfg) {
        if (!touching) {
            s.cursor(CursorState(curX, curY, CursorMode.IDLE, 0f, null))
            return
        }
        val dx = palmX - palmRefX
        var dy = palmY - palmRefY
        if (cfg.invertScroll) dy = -dy
        val x = (w / 2f + dx).coerceIn(0.05f * w, 0.95f * w)
        val y = (h * 0.5f + dy).coerceIn(0.08f * h, 0.92f * h)
        touchX = x
        touchY = y
        s.touchMove(x, y)
        s.cursor(CursorState(x, y, CursorMode.SCROLL, 0f, "Scroll"))
    }

    private fun palmEnd(s: ControlSink) {
        if (touching) {
            s.touchEnd(touchX, touchY)
            touching = false
        }
    }

    // ---------------------------------------------------------------- thumbs

    private fun thumbUpdate(s: ControlSink, now: Long) {
        val up = pose == Pose.THUMB_UP
        if (s.isRinging()) {
            val prog = ((now - thumbStart).toFloat() / 700f).coerceIn(0f, 1f)
            if (!thumbFired && now - thumbStart >= 700L) {
                thumbFired = true
                if (up) s.answerCall() else s.declineCall()
            }
            s.cursor(CursorState(curX, curY, CursorMode.IDLE, if (thumbFired) 0f else prog, if (up) "Answer" else "Decline"))
            return
        }
        if (now >= nextVolume) {
            nextVolume = now + 450L
            s.perform(if (up) MenuAction.VOLUME_UP else MenuAction.VOLUME_DOWN)
        }
        s.cursor(CursorState(curX, curY, CursorMode.IDLE, 0f, if (up) "Volume +" else "Volume -"))
    }

    // ---------------------------------------------------------------- hold gestures

    private fun holdNeeded(s: ControlSink, cfg: Cfg): Long {
        if (s.isPaused()) return if (pose == Pose.THREE) cfg.holdMs * 3L / 2L else 0L
        return when (pose) {
            Pose.FIST, Pose.TWO, Pose.ROCK, Pose.SHAKA, Pose.PINKY, Pose.FOUR, Pose.MENU3 -> cfg.holdMs.toLong()
            Pose.THREE -> cfg.holdMs * 3L / 2L
            else -> 0L
        }
    }

    private fun holdLabel(s: ControlSink): String? = when (pose) {
        Pose.FIST -> "Back"
        Pose.TWO -> "Home"
        Pose.ROCK -> "Recent apps"
        Pose.SHAKA -> "Notifications"
        Pose.PINKY -> "Play / pause"
        Pose.FOUR -> "Screenshot"
        Pose.THREE -> if (s.isPaused()) "Resume" else "Pause"
        Pose.MENU3 -> if (s.menuVisible()) "Close menu" else "Menu"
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
        if (s.isPaused()) {
            if (pose == Pose.THREE) s.setPaused(false)
            return
        }
        when (pose) {
            Pose.FIST -> s.perform(MenuAction.BACK)
            Pose.TWO -> s.perform(MenuAction.HOME)
            Pose.ROCK -> s.perform(MenuAction.RECENTS)
            Pose.SHAKA -> s.perform(MenuAction.NOTIFICATIONS)
            Pose.PINKY -> s.perform(MenuAction.PLAY_PAUSE)
            Pose.FOUR -> s.perform(MenuAction.SCREENSHOT)
            Pose.THREE -> s.setPaused(true)
            Pose.MENU3 -> s.toggleMenu()
            else -> Unit
        }
    }

    // ---------------------------------------------------------------- hand lost

    private fun handleLost(s: ControlSink, now: Long) {
        if (lastSeen == 0L) return
        val gap = now - lastSeen
        if (gap < 250L) return
        if (touching) {
            s.touchEnd(touchX, touchY)
            touching = false
        }
        pose = Pose.NONE
        cand = Pose.NONE
        holdPose = Pose.NONE
        pinchRaw = false
        closing = false
        fx.reset()
        fy.reset()
        pfx.reset()
        pfy.reset()
        if (s.isPaused() || gap > 2500L || !hasPos) {
            s.hideCursor()
        } else {
            s.cursor(CursorState(curX, curY, CursorMode.IDLE, 0f, null, 0f, 0f, true))
        }
    }

    companion object {
        private const val GRAB_MS = 450L
        private const val COOLDOWN_MS = 900L
    }
}
