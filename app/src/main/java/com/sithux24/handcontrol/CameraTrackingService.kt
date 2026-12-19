package com.sithux24.handcontrol

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Size
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Foreground service that keeps the front camera running and feeds frames to the hand tracker.
 * It must be started from the visible app (Android only allows camera foreground services that way).
 */
class CameraTrackingService : LifecycleService() {

    companion object {
        const val ACTION_STOP = "com.sithux24.handcontrol.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.sithux24.handcontrol.TOGGLE_PAUSE"
        private const val CHANNEL_ID = "hand_control_tracking"
        private const val NOTIF_ID = 42

        @Volatile
        var running = false
    }

    private var executor: ExecutorService? = null
    private var tracker: HandTracker? = null
    private var engine: GestureEngine? = null
    private var closeDetector: CloseModeDetector? = null
    private var provider: ProcessCameraProvider? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                val svc = HandControlService.instance
                if (svc != null) svc.setPaused(!svc.isPaused())
                return START_NOT_STICKY
            }
        }
        if (!startAsForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (tracker == null) startTracking()
        return START_NOT_STICKY
    }

    private fun startAsForeground(): Boolean {
        return try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Hand tracking", NotificationManager.IMPORTANCE_LOW)
            )
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val stop = PendingIntent.getService(
                this, 1, Intent(this, CameraTrackingService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val pause = PendingIntent.getService(
                this, 2, Intent(this, CameraTrackingService::class.java).setAction(ACTION_TOGGLE_PAUSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val icon = Icon.createWithResource(this, R.drawable.ic_stat)
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Hand Control is on")
                .setContentText("Camera is watching for your hand gestures")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(icon, "Pause / Resume", pause).build())
                .addAction(Notification.Action.Builder(icon, "Stop", stop).build())
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            } else {
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (e: Exception) {
            Toast.makeText(this, "Open the Hand Control app and press Start again", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun startTracking() {
        if (HandControlService.instance == null) {
            Toast.makeText(this, "Turn on the Hand Control accessibility service first", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        try {
            assets.open(HandTracker.MODEL_FILE).close()
        } catch (e: Exception) {
            Toast.makeText(this, "Hand model file is missing from the app", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        val eng = GestureEngine(this) { HandControlService.instance }
        engine = eng
        val close = CloseModeDetector { HandControlService.instance }
        closeDetector = close
        var wasClose = false
        try {
            tracker = HandTracker(
                this,
                listener = { hand, t -> eng.onFrame(hand, t) },
                onError = { msg -> android.util.Log.w("HandControl", msg) },
                closeMode = {
                    val c = Prefs.getBool(this, Prefs.KEY_CLOSE, false)
                    if (c != wasClose) {
                        wasClose = c
                        if (c) eng.reset() else close.reset()
                    }
                    c
                },
                onLuma = { l, w, h, t -> close.onLuma(l, w, h, t) }
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start hand tracking: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        executor = Executors.newSingleThreadExecutor()
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                val selector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(320, 240), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(executor!!) { proxy -> tracker?.detect(proxy) ?: proxy.close() }
                p.unbindAll()
                p.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                running = true
            } catch (e: Exception) {
                Toast.makeText(this, "Front camera not available: ${e.message}", Toast.LENGTH_LONG).show()
                stopSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        running = false
        try {
            provider?.unbindAll()
        } catch (e: Exception) {
        }
        provider = null
        tracker?.close()
        tracker = null
        engine?.reset()
        engine = null
        closeDetector = null
        executor?.shutdown()
        executor = null
        HandControlService.instance?.hideCursor()
        super.onDestroy()
    }
}
