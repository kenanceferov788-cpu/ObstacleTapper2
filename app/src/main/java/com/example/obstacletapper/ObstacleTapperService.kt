package com.example.obstacletapper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import android.widget.Toast

class ObstacleTapperService : AccessibilityService() {

    companion object {
        var isServiceRunning: Boolean = false
            private set

        private const val CHANNEL_ID = "obstacle_tapper_channel"
        private const val NOTIF_ID = 1001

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
    private var windowManager: WindowManager? = null
    private var debugOverlay: TextView? = null
    private val handler = Handler(Looper.getMainLooper())

    private var screenWidth = 1080
    private var screenHeight = 2340
    private var screenDensity = 420

    private var lastTapTime = 0L
    private var tapCount = 0
    private var lastUiUpdate = 0L
    private val hsv = FloatArray(3)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            cleanupCapture()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isServiceRunning = true

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi
    }

    private fun showDebugOverlay(x1: Int, y1: Int, x2: Int, y2: Int) {
        removeDebugOverlay()
        val border = GradientDrawable().apply {
            setColor(Color.argb(40, 0, 255, 0))
            setStroke(4, Color.GREEN)
        }
        val tv = TextView(this).apply {
            background = border
            setTextColor(Color.YELLOW)
            textSize = 10f
            gravity = Gravity.CENTER
            text = "px:0 | tap:0"
        }
        val params = WindowManager.LayoutParams(
            (x2 - x1).coerceAtLeast(80),
            (y2 - y1).coerceAtLeast(50),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = x1
            y = y1
        }
        try {
            windowManager?.addView(tv, params)
            debugOverlay = tv
        } catch (_: Exception) {}
    }

    private fun removeDebugOverlay() {
        debugOverlay?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {}
        }
        debugOverlay = null
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Obstacle Tapper",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }

        val notifBuilder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = notifBuilder
            .setContentTitle("Obstacle Tapper aktivdir")
            .setContentText("PACCO RUN ekranı izlənilir")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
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
        tapCount = 0
        try {
            startForegroundCompat()

            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data) ?: return
            mediaProjection = mp
            mp.registerCallback(projectionCallback, handler)

            val captureWidth = (screenWidth / 2).coerceAtLeast(360)
            val captureHeight = (screenHeight / 2).coerceAtLeast(640)

            // Daha geniş skan zolağı: x=0.36..0.54, y=0.655..0.705
            val scanXStart = (captureWidth * 0.36f).toInt()
            val scanXEnd = (captureWidth * 0.54f).toInt()
            val scanYStart = (captureHeight * 0.655f).toInt()
            val scanYEnd = (captureHeight * 0.705f).toInt()

            showDebugOverlay(
                (screenWidth * 0.36f).toInt(),
                (screenHeight * 0.655f).toInt(),
                (screenWidth * 0.54f).toInt(),
                (screenHeight * 0.705f).toInt()
            )

            imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            virtualDisplay = mp.createVirtualDisplay(
                "PaccoObstacleDetector",
                captureWidth,
                captureHeight,
                screenDensity / 2,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                handler
            )

            val minRedSat = (0.55f + (diffThreshold.coerceIn(10, 150) / 150f) * 0.22f)
                .coerceIn(0.58f, 0.85f)

            Toast.makeText(this, "İzləmə başladı! Yaşıl çərçivəyə baxın", Toast.LENGTH_SHORT).show()

            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val limit = buffer.limit()

                    var obstaclePixels = 0

                    for (y in scanYStart..scanYEnd step 2) {
                        for (x in scanXStart..scanXEnd step 2) {
                            val offset = y * rowStride + x * pixelStride
                            if (offset < 0 || offset + 2 >= limit) continue

                            val r = buffer.get(offset).toInt() and 0xFF
                            val g = buffer.get(offset + 1).toInt() and 0xFF
                            val b = buffer.get(offset + 2).toInt() and 0xFF

                            Color.RGBToHSV(r, g, b, hsv)
                            val hue = hsv[0]
                            val sat = hsv[1]
                            val valBright = hsv[2]

                            if (valBright >= 0.35f) {
                                val isRedObstacle = (hue < 20f || hue > 340f) && sat >= minRedSat
                                val isGreenBush = (hue in 100f..160f && sat >= 0.50f)
                                val isBlueBox = (hue in 190f..240f && sat >= 0.50f)

                                if (isRedObstacle || isGreenBush || isBlueBox) {
                                    obstaclePixels++
                                }
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (obstaclePixels >= 10 && (now - lastTapTime) > cooldownMs) {
                        lastTapTime = now
                        tapCount++
                        performTap(screenWidth * 0.5f, screenHeight * 0.45f)
                    }

                    if (now - lastUiUpdate > 120) {
                        lastUiUpdate = now
                        val pxCopy = obstaclePixels
                        val tapCopy = tapCount
                        handler.post {
                            debugOverlay?.text = "px:$pxCopy | tap:$tapCopy"
                        }
                    }
                } finally {
                    image.close()
                }
            }, handler)
        } catch (e: Exception) {
            Toast.makeText(this, "Xəta: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 70)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun cleanupCapture() {
        removeDebugOverlay()
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {}
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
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
