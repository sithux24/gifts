package com.sithux24.handcontrol

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult

/** Wraps MediaPipe Hand Landmarker. Frames go in, Hand? comes out through [listener]. */
class HandTracker(
    context: Context,
    private val listener: (Hand?, Long) -> Unit,
    private val onError: (String) -> Unit,
    private val closeMode: () -> Boolean,
    private val onLuma: (IntArray, Int, Int, Long) -> Unit
) {
    private var landmarker: HandLandmarker? = null
    private var lastTimestamp = 0L

    init {
        val base = BaseOptions.builder()
            .setModelAssetPath(MODEL_FILE)
            .setDelegate(Delegate.CPU)
            .build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setResultListener { result, input -> handleResult(result, input) }
            .setErrorListener { e -> onError(e.message ?: "Hand tracking error") }
            .build()
        landmarker = HandLandmarker.createFromOptions(context.applicationContext, options)
    }

    /** Called on the camera analysis thread. Always closes the proxy. */
    fun detect(proxy: ImageProxy) {
        val lm = landmarker
        if (lm == null) {
            proxy.close()
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val frame: Bitmap = try {
            proxy.toBitmap()
        } catch (e: Exception) {
            proxy.close()
            return
        }
        proxy.close()

        val matrix = Matrix()
        matrix.postRotate(rotation.toFloat())
        matrix.postScale(-1f, 1f)   // front camera: mirror so moving right moves the cursor right

        if (closeMode()) {
            // Close mode: only brightness matters, so use a tiny grid and skip hand tracking.
            val small = Bitmap.createScaledBitmap(frame, 32, 24, true)
            val up = Bitmap.createBitmap(small, 0, 0, small.width, small.height, matrix, true)
            val w = up.width
            val h = up.height
            val px = IntArray(w * h)
            up.getPixels(px, 0, w, 0, 0, w, h)
            val luma = IntArray(w * h) {
                val c = px[it]
                (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
            }
            onLuma(luma, w, h, SystemClock.uptimeMillis())
            return
        }
        val upright = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, matrix, true)

        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTimestamp) ts = lastTimestamp + 1
        lastTimestamp = ts
        try {
            lm.detectAsync(BitmapImageBuilder(upright).build(), ts)
        } catch (e: Exception) {
            onError(e.message ?: "Hand tracking error")
        }
    }

    private fun handleResult(result: HandLandmarkerResult, input: MPImage) {
        val now = SystemClock.uptimeMillis()
        val hands = result.landmarks()
        if (hands.isEmpty()) {
            listener(null, now)
            return
        }
        val l = hands[0]
        if (l.size < 21) {
            listener(null, now)
            return
        }
        val nx = FloatArray(21) { l[it].x() }
        val ny = FloatArray(21) { l[it].y() }
        val aspect = input.width.toFloat() / input.height.toFloat()
        listener(Hand(nx, ny, aspect), now)
    }

    fun close() {
        try {
            landmarker?.close()
        } catch (e: Exception) {
        }
        landmarker = null
    }

    companion object {
        const val MODEL_FILE = "hand_landmarker.task"
    }
}
