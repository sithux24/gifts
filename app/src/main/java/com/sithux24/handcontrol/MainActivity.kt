package com.sithux24.handcontrol

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private lateinit var statusCamera: TextView
    private lateinit var statusAccess: TextView
    private lateinit var statusRun: TextView
    private lateinit var startButton: Button

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(32))
        }
        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)

        root.addView(title("Hand Control"))
        root.addView(body("Use your phone without touching it. Prop the phone up so the front camera can see your hand, then use the gestures below."))

        root.addView(section("Setup"))
        statusCamera = body("")
        statusAccess = body("")
        statusRun = body("")
        root.addView(statusCamera)
        root.addView(button("1. Allow camera and notifications") { askBasicPermissions() })
        root.addView(statusAccess)
        root.addView(button("2. Turn on the Hand Control accessibility service") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(small("If the switch is greyed out: open App info for Hand Control, tap the three dots at the top right, choose \"Allow restricted settings\", then try again."))
        root.addView(button("Open App info (for restricted settings)") {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        })
        root.addView(statusRun)
        startButton = button("3. Start") { toggleRun() }
        root.addView(startButton)

        root.addView(section("Recommended"))
        root.addView(button("Let it answer / decline calls (phone permission)") {
            requestPermissions(
                arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS), 2
            )
        })
        root.addView(button("Stop battery saver from killing it") { askBatteryException() })
        root.addView(small("On Xiaomi / Redmi also open Settings > Apps > Manage apps > Hand Control, turn on Autostart, and set Battery saver to No restrictions."))

        root.addView(section("Settings"))
        root.addView(toggle("Close mode (hand 3-4 cm from the camera)", Prefs.KEY_CLOSE, false))
        root.addView(slider("Cursor speed (higher = move your hand less)", Prefs.KEY_SPEED, 0, 100, 55))
        root.addView(slider("Smoothing (higher = steadier, slightly slower)", Prefs.KEY_SMOOTH, 0, 100, 55))
        root.addView(slider("Hold time for command gestures (ms)", Prefs.KEY_HOLD, 500, 2000, 1000))
        root.addView(slider("Cursor size", Prefs.KEY_CURSOR, 5, 30, 9))
        root.addView(toggle("Vibrate on tap and commands", Prefs.KEY_HAPTIC, true))
        root.addView(toggle("Show gesture names next to the cursor", Prefs.KEY_LABELS, true))
        root.addView(toggle("Reverse scroll direction", Prefs.KEY_INVERT, false))

        root.addView(section("Normal mode (hand 30-60 cm)"))
        root.addView(
            body(
                "Index finger only: cursor. The cursor freezes while you close your fingers, so taps land where you aimed.\n" +
                    "Pinch and let go: tap.\n" +
                    "Pinch and move: drag / scroll.\n" +
                    "Pinch, hold still, then move: grab and move an icon (also a long press if you do not move).\n" +
                    "Open palm, move: scroll / swipe. The page follows your palm.\n" +
                    "Thumb up / down: volume up / down (hold to keep going).\n\n" +
                    "Hold for 1 second:\n" +
                    "   fist = back\n" +
                    "   two fingers (index + middle) = home\n" +
                    "   index + little finger = recent apps\n" +
                    "   thumb + little finger = notifications\n" +
                    "   little finger only = play / pause\n" +
                    "   four fingers, thumb across the palm = screenshot\n" +
                    "   index + middle + little finger = quick menu (quick settings, lock, power, mute...)\n" +
                    "Hold three fingers (index + middle + ring) for 1.5 seconds: pause / resume.\n" +
                    "While a call rings: thumb up answers, thumb down declines."
            )
        )
        root.addView(section("Close mode (hand 3-4 cm)"))
        root.addView(
            body(
                "Pass your hand up / down / left / right over the camera: swipe.\n" +
                    "Cover the camera for 1 second, then lift: tap the middle of the screen.\n" +
                    "Cover the camera for 2 seconds: back."
            )
        )
        root.addView(section("Tips"))
        root.addView(
            body(
                "Good light on your hand and a plain background help most. Keep fingers pointing up and the hand 30-50 cm away.\n\n" +
                    "It cannot unlock the phone from the lock screen. For typing, tap the microphone key on your keyboard and speak."
            )
        )
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    // ---------------------------------------------------------------- logic

    private fun cameraGranted() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun accessibilityOn(): Boolean {
        if (HandControlService.instance != null) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        val me = ComponentName(this, HandControlService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }

    private fun refresh() {
        val cam = cameraGranted()
        val acc = accessibilityOn()
        val run = CameraTrackingService.running
        statusCamera.text = if (cam) "Camera permission: allowed" else "Camera permission: NOT allowed yet"
        statusCamera.setTextColor(if (cam) Color.rgb(46, 125, 50) else Color.rgb(198, 40, 40))
        statusAccess.text = if (acc) "Accessibility service: ON" else "Accessibility service: OFF"
        statusAccess.setTextColor(if (acc) Color.rgb(46, 125, 50) else Color.rgb(198, 40, 40))
        statusRun.text = if (run) "Tracking: RUNNING" else "Tracking: stopped"
        statusRun.setTextColor(if (run) Color.rgb(46, 125, 50) else Color.DKGRAY)
        startButton.text = if (run) "Stop" else "3. Start"
    }

    private fun askBasicPermissions() {
        val list = ArrayList<String>()
        list.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(list.toTypedArray(), 1)
    }

    private fun askBatteryException() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } else {
            android.widget.Toast.makeText(this, "Already allowed", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleRun() {
        if (CameraTrackingService.running) {
            stopService(Intent(this, CameraTrackingService::class.java))
            startButton.postDelayed({ refresh() }, 400)
            return
        }
        if (!cameraGranted()) {
            askBasicPermissions()
            return
        }
        if (!accessibilityOn()) {
            android.widget.Toast.makeText(this, "Turn on the accessibility service first (step 2)", android.widget.Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, CameraTrackingService::class.java))
        startButton.postDelayed({ refresh() }, 1200)
        android.widget.Toast.makeText(this, "Started. Show your hand to the front camera.", android.widget.Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- UI helpers

    private fun title(t: String) = TextView(this).apply {
        text = t
        textSize = 28f
        setTextColor(Color.BLACK)
        setPadding(0, 0, 0, dp(8))
    }

    private fun section(t: String) = TextView(this).apply {
        text = t
        textSize = 20f
        setTextColor(Color.rgb(21, 101, 192))
        setPadding(0, dp(22), 0, dp(6))
    }

    private fun body(t: String) = TextView(this).apply {
        text = t
        textSize = 15f
        setTextColor(Color.DKGRAY)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun small(t: String) = TextView(this).apply {
        text = t
        textSize = 13f
        setTextColor(Color.GRAY)
        setPadding(0, dp(2), 0, dp(6))
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun toggle(label: String, key: String, def: Boolean): View {
        val sw = Switch(this)
        sw.text = label
        sw.textSize = 15f
        sw.isChecked = Prefs.getBool(this, key, def)
        sw.setPadding(0, dp(8), 0, dp(8))
        sw.setOnCheckedChangeListener { _, checked -> Prefs.putBool(this, key, checked) }
        return sw
    }

    private fun slider(label: String, key: String, min: Int, max: Int, def: Int): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setPadding(0, dp(6), 0, dp(6))
        }
        val value = Prefs.getInt(this, key, def).coerceIn(min, max)
        val tv = body("$label: $value")
        val sb = SeekBar(this)
        sb.max = max - min
        sb.progress = value - min
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = progress + min
                tv.text = "$label: $v"
                if (fromUser) Prefs.putInt(this@MainActivity, key, v)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        box.addView(tv)
        box.addView(sb)
        return box
    }
}
