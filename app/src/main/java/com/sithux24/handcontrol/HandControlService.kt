package com.sithux24.handcontrol

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.hypot
import androidx.core.content.ContextCompat

/**
 * Performs the real phone actions (tap, swipe, Home, Back...) and draws the overlay.
 * The camera side lives in CameraTrackingService and talks to this through ControlSink.
 */
class HandControlService : AccessibilityService(), ControlSink {

    companion object {
        @Volatile
        var instance: HandControlService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var overlay: OverlayView? = null

    @Volatile private var busy = false
    @Volatile private var paused = false
    @Volatile private var ringing = false
    @Volatile private var menuShown = false

    @Volatile private var latestCursor: CursorState? = null
    @Volatile private var cursorPosted = false
    private var notice: String? = null
    private var receiverRegistered = false

    private val phoneReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val st = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
            ringing = st == TelephonyManager.EXTRA_STATE_RINGING
            main.post { refreshStatus() }
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        addOverlay()
        try {
            ContextCompat.registerReceiver(
                this, phoneReceiver,
                IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        } catch (e: Exception) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        main.post { overlay?.invalidate() }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        if (instance === this) instance = null
        stopService(Intent(this, CameraTrackingService::class.java))
        if (receiverRegistered) {
            try {
                unregisterReceiver(phoneReceiver)
            } catch (e: Exception) {
            }
            receiverRegistered = false
        }
        removeOverlay()
    }

    private fun addOverlay() {
        if (overlay != null) return
        val v = OverlayView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try {
            wm?.addView(v, lp)
            overlay = v
            applyPrefs()
        } catch (e: Exception) {
            overlay = null
        }
    }

    private fun removeOverlay() {
        val v = overlay ?: return
        try {
            wm?.removeView(v)
        } catch (e: Exception) {
        }
        overlay = null
    }

    private fun applyPrefs() {
        val cfg = Prefs.load(this)
        overlay?.let {
            it.showLabels = cfg.showLabels
            it.cursorDp = cfg.cursorDp
        }
    }

    // ------------------------------------------------------------ ControlSink: screen

    @Suppress("DEPRECATION")
    override fun screenWidth(): Int {
        val m = DisplayMetrics()
        wm?.defaultDisplay?.getRealMetrics(m)
        return m.widthPixels
    }

    @Suppress("DEPRECATION")
    override fun screenHeight(): Int {
        val m = DisplayMetrics()
        wm?.defaultDisplay?.getRealMetrics(m)
        return m.heightPixels
    }

    // ------------------------------------------------------------ ControlSink: cursor

    override fun cursor(state: CursorState) {
        latestCursor = state
        if (cursorPosted) return
        cursorPosted = true
        main.post {
            cursorPosted = false
            val ov = overlay ?: return@post
            ov.cursor = latestCursor
            ov.updateHover()
            ov.invalidate()
        }
    }

    override fun hideCursor() {
        latestCursor = null
        main.post {
            overlay?.let {
                it.cursor = null
                it.updateHover()
                it.invalidate()
            }
        }
    }

    private fun showNotice(msg: String) {
        notice = msg
        refreshStatus()
        main.postDelayed({
            if (notice == msg) {
                notice = null
                refreshStatus()
            }
        }, 1800L)
    }

    private fun refreshStatus() {
        val text = when {
            paused -> "Paused - hold open palm to resume"
            ringing -> "Incoming call - thumb up: answer, thumb down: decline"
            else -> notice
        }
        overlay?.let {
            it.statusText = text
            it.invalidate()
        }
    }

    // ------------------------------------------------------------ ControlSink: touch actions

    private fun clampX(x: Float) = x.coerceIn(1f, (screenWidth() - 1).toFloat())
    private fun clampY(y: Float) = y.coerceIn(1f, (screenHeight() - 1).toFloat())

    private fun dispatch(path: Path, durationMs: Long) {
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        busy = true
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                busy = false
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                busy = false
            }
        }, null)
        if (!ok) busy = false
    }

    private fun buzz(ms: Long = 18L) {
        if (!Prefs.load(this).haptic) return
        try {
            @Suppress("DEPRECATION")
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
        }
    }

    override fun tap(x: Float, y: Float) {
        main.post {
            val px = clampX(x)
            val py = clampY(y)
            val p = Path()
            p.moveTo(px, py)
            dispatch(p, 45L)
            overlay?.flash(px, py, Color.rgb(102, 187, 106))
            buzz()
        }
    }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        main.post {
            val p = Path()
            p.moveTo(clampX(x1), clampY(y1))
            p.lineTo(clampX(x2), clampY(y2))
            dispatch(p, durationMs)
        }
    }

    // ---- live touch session: a finger that stays down and follows the hand

    private var session: GestureDescription.StrokeDescription? = null
    private var sessActive = false
    private var sessEnding = false
    private var sessInFlight = false
    private var sessX = 0f
    private var sessY = 0f
    @Volatile private var sessTX = 0f
    @Volatile private var sessTY = 0f
    @Volatile private var sessLastUpdate = 0L

    override fun touchBegin(x: Float, y: Float, holdMs: Long) {
        main.post {
            if (sessActive) resetSession()
            val px = clampX(x)
            val py = clampY(y)
            val p = Path()
            p.moveTo(px, py)
            val st = GestureDescription.StrokeDescription(p, 0L, holdMs.coerceAtLeast(1L), true)
            session = st
            sessX = px
            sessY = py
            sessTX = px
            sessTY = py
            sessLastUpdate = SystemClock.uptimeMillis()
            sessEnding = false
            sessActive = true
            if (holdMs > 100L) buzz(30L)
            sendSession(st)
        }
    }

    override fun touchMove(x: Float, y: Float) {
        sessTX = clampX(x)
        sessTY = clampY(y)
        sessLastUpdate = SystemClock.uptimeMillis()
    }

    override fun touchEnd(x: Float, y: Float) {
        main.post {
            if (!sessActive) return@post
            sessTX = clampX(x)
            sessTY = clampY(y)
            sessEnding = true
            if (!sessInFlight) nextSegment()
        }
    }

    private fun resetSession() {
        sessActive = false
        sessEnding = false
        sessInFlight = false
        session = null
    }

    private fun sendSession(st: GestureDescription.StrokeDescription) {
        sessInFlight = true
        val g = GestureDescription.Builder().addStroke(st).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                main.post {
                    sessInFlight = false
                    nextSegment()
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                main.post { resetSession() }
            }
        }, null)
        if (!ok) resetSession()
    }

    private fun nextSegment() {
        if (!sessActive) return
        val st = session ?: return
        if (!sessEnding && SystemClock.uptimeMillis() - sessLastUpdate > 1500L) sessEnding = true
        val tx = sessTX
        val ty = sessTY
        val fin = sessEnding
        val p = Path()
        p.moveTo(sessX, sessY)
        if (hypot(tx - sessX, ty - sessY) >= 1f) p.lineTo(tx, ty) else p.lineTo(sessX + 0.01f, sessY)
        val next = try {
            st.continueStroke(p, 0L, if (fin) 30L else 50L, !fin)
        } catch (e: Exception) {
            resetSession()
            return
        }
        session = next
        sessX = tx
        sessY = ty
        if (fin) sessActive = false
        sendSession(next)
    }

    private fun isTouchBusy() = sessActive

    // ------------------------------------------------------------ ControlSink: menu

    override fun menuVisible(): Boolean = menuShown

    override fun toggleMenu() {
        main.post {
            if (menuShown) closeMenuNow() else openMenuNow()
        }
    }

    private fun openMenuNow() {
        menuShown = true
        overlay?.let {
            it.menuOpen = true
            it.updateHover()
            it.invalidate()
        }
    }

    private fun closeMenuNow() {
        menuShown = false
        overlay?.let {
            it.menuOpen = false
            it.invalidate()
        }
    }

    override fun menuTap(x: Float, y: Float) {
        main.post {
            val ov = overlay ?: return@post
            val action = ov.tileAt(x, y)
            if (action == null) {
                closeMenuNow()
                return@post
            }
            ov.flash(x, y, Color.rgb(41, 182, 246))
            runMenuAction(action)
        }
    }

    private fun runMenuAction(a: MenuAction) {
        when (a) {
            MenuAction.VOLUME_UP, MenuAction.VOLUME_DOWN, MenuAction.MUTE, MenuAction.PLAY_PAUSE -> execute(a)
            MenuAction.CLOSE -> closeMenuNow()
            MenuAction.PAUSE -> {
                closeMenuNow()
                execute(a)
            }
            else -> {
                closeMenuNow()
                // Let the menu disappear before the action runs.
                main.postDelayed({ execute(a) }, 180L)
            }
        }
    }

    /** Called by the gesture engine for hold gestures and thumbs. */
    override fun perform(action: MenuAction) {
        main.post {
            closeMenuNow()
            showNotice(action.label)
            buzz(25L)
            execute(action)
        }
    }

    private fun execute(a: MenuAction) {
        when (a) {
            MenuAction.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            MenuAction.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            MenuAction.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            MenuAction.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            MenuAction.QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            MenuAction.POWER -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            MenuAction.SCREENSHOT ->
                if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                else showNotice("Screenshot needs Android 9 or newer")
            MenuAction.LOCK ->
                if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                else showNotice("Lock screen needs Android 9 or newer")
            MenuAction.VOLUME_UP -> adjustVolume(AudioManager.ADJUST_RAISE)
            MenuAction.VOLUME_DOWN -> adjustVolume(AudioManager.ADJUST_LOWER)
            MenuAction.MUTE -> adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE)
            MenuAction.PLAY_PAUSE -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            MenuAction.PAUSE -> setPaused(true)
            MenuAction.CLOSE -> Unit
        }
    }

    private fun adjustVolume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustVolume(direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun mediaKey(code: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    // ------------------------------------------------------------ ControlSink: calls

    override fun isRinging(): Boolean = ringing

    override fun answerCall() {
        main.post {
            try {
                val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                tm.acceptRingingCall()
                showNotice("Answered")
            } catch (e: SecurityException) {
                showNotice("Allow phone permission in the Hand Control app")
            } catch (e: Exception) {
                showNotice("Could not answer")
            }
        }
    }

    override fun declineCall() {
        main.post {
            try {
                if (Build.VERSION.SDK_INT >= 28) {
                    val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    tm.endCall()
                    showNotice("Declined")
                }
            } catch (e: SecurityException) {
                showNotice("Allow phone permission in the Hand Control app")
            } catch (e: Exception) {
                showNotice("Could not decline")
            }
        }
    }

    // ------------------------------------------------------------ ControlSink: pause

    override fun isPaused(): Boolean = paused

    override fun setPaused(paused: Boolean) {
        this.paused = paused
        main.post {
            if (paused) {
                closeMenuNow()
                overlay?.let {
                    it.cursor = null
                    it.invalidate()
                }
            } else {
                showNotice("Resumed")
            }
            refreshStatus()
        }
    }
}
