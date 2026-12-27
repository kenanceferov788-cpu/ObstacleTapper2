package com.example.obstacletapper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class ObstacleTapperService : AccessibilityService() {

    companion object {
        var isServiceRunning: Boolean = false
            private set

        private var instance: ObstacleTapperService? = null

        fun startProjection(
            resultCode: Int,
            data: Intent,
            roiXRatio: Float,
            roiYRatio: Float,
            diffThreshold: Int,
            cooldownMs: Long
        ) {
            instance?.beginCapture(resultCode, data, roiXRatio, roiYRatio, diffThreshold, cooldownMs)
        }

        fun stopProjection() {
            instance?.cleanupCapture()
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val handler = Handler(Looper.getMainLooper())

    private var screenWidth = 1080
    private var screenHeight = 2340
    private var screenDensity = 420

    private var lastTapTime = 0L
    private val hsv = FloatArray(3)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isServiceRunning = true

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi
    }

    private fun beginCapture(
        resultCode: Int,
        data: Intent,
        @Suppress("UNUSED_PARAMETER") roiXRatio: Float,
        @Suppress("UNUSED_PARAMETER") roiYRatio: Float,
        diffThreshold: Int,
        cooldownMs: Long
    ) {
        cleanupCapture()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resultCode, data)

        val captureWidth = (screenWidth / 2).coerceAtLeast(360)
        val captureHeight = (screenHeight / 2).coerceAtLeast(640)

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "PaccoObstacleDetector",
            captureWidth,
            captureHeight,
            screenDensity / 2,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )

        val scanXStart = (captureWidth * 0.40f).toInt()
        val scanXEnd = (captureWidth * 0.50f).toInt()
        val scanYStart = (captureHeight * 0.678f).toInt()
        val scanYEnd = (captureHeight * 0.698f).toInt()

        val minSaturation = (0.40f + (diffThreshold.coerceIn(10, 150) / 150f) * 0.40f)
            .coerceIn(0.45f, 0.85f)

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride

                var obstaclePixels = 0

                for (y in scanYStart..scanYEnd step 2) {
                    for (x in scanXStart..scanXEnd step 2) {
                        val offset = y * rowStride + x * pixelStride
                        val r = buffer.get(offset).toInt() and 0xFF
                        val g = buffer.get(offset + 1).toInt() and 0xFF
                        val b = buffer.get(offset + 2).toInt() and 0xFF

                        Color.RGBToHSV(r, g, b, hsv)
                        val hue = hsv[0]
                        val sat = hsv[1]
                        val valBright = hsv[2]

                        if (sat >= minSaturation && valBright >= 0.35f) {
                            val isRedObstacle = (hue < 22f || hue > 340f)
                            val isGreenBush = (hue in 105f..155f && sat >= 0.55f)
                            val isBlueBox = (hue in 195f..235f && sat >= 0.55f)

                            if (isRedObstacle || isGreenBush || isBlueBox) {
                                obstaclePixels++
                            }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (obstaclePixels >= 10 && (now - lastTapTime) > cooldownMs) {
                    lastTapTime = now
                    performTap(screenWidth * 0.5f, screenHeight * 0.5f)
                }
            } finally {
                image.close()
            }
        }, handler)
    }

    private fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun cleanupCapture() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        cleanupCapture()
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanupCapture()
        isServiceRunning = false
        instance = null
    }
}
